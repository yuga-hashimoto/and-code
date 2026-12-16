# AndCode

<p align="center">
  <a href="https://github.com/yuga-hashimoto/and-code/actions/workflows/android.yml"><img src="https://github.com/yuga-hashimoto/and-code/actions/workflows/android.yml/badge.svg" alt="CI" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code/releases/latest"><img src="https://img.shields.io/github/v/release/yuga-hashimoto/and-code" alt="Sürüm" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/yuga-hashimoto/and-code" alt="Lisans: MIT" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code/releases/latest"><img src="https://img.shields.io/github/downloads/yuga-hashimoto/and-code/total" alt="İndirmeler" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code/discussions"><img src="https://img.shields.io/github/discussions/yuga-hashimoto/and-code" alt="Tartışmalar" /></a>
  <a href="https://snyk.io/test/github/yuga-hashimoto/and-code"><img src="https://snyk.io/test/github/yuga-hashimoto/and-code/badge.svg" alt="Bilinen Güvenlik Açıkları" /></a>
</p>

**Claude Code, OpenAI Codex, OpenCode ve Google Antigravity'yi terminale veya PC'ye ihtiyaç duymadan, yerel bir arayüzle Android üzerinde çalıştırın.**

AndCode, resmi AI kodlama ajanlarını dokunmatik öncelikli bir Kotlin/Jetpack Compose uygulamasıyla telefonunuza getirir. Ajanları otomatik yapılandırılmış bir PRoot Linux çalışma zamanıyla doğrudan cihazda çalıştırın veya PC/Mac/Linux üzerindeki bir OpenCode sunucusuna uzaktan bağlanıp sohbet ortasında devir yapın.

<p align="center">
  <a href="https://f-droid.org/packages/com.yugahashimoto.andcode/"><img src="https://f-droid.org/badge/get-it-on.png" alt="F-Droid'den edinin" height="72" /></a>
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.yugahashimoto.andcode%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fyuga-hashimoto%2Fand-code%22%2C%22author%22%3A%22yuga-hashimoto%22%2C%22name%22%3A%22AndCode%22%2C%22additionalSettings%22%3A%22%7B%5C%22apkFilterRegEx%5C%22%3A%5C%22%5Eand-code-v%5B0-9.%5D%2B-release%5C%5C%5C%5C.apk%24%5C%22%7D%22%7D"><img src="docs/badges/badge_obtainium.png" alt="Obtainium ile edinin" height="72" /></a>
</p>

<p align="center">
  <a href="https://github.com/yuga-hashimoto/and-code/releases/latest"><strong>APK indir (GitHub Releases)</strong></a>
  &nbsp;·&nbsp;
  <a href="https://yuga-hashimoto.github.io/and-code/"><strong>Web sitesi</strong></a>
  &nbsp;·&nbsp;
  <a href="https://github.com/yuga-hashimoto/and-code/discussions"><strong>Tartışmalar</strong></a>
</p>

<p align="center">
  <a href="README.md">English</a> | <a href="README.ja.md">日本語</a> | <a href="README.zh-CN.md">简体中文</a> | <a href="README.es.md">Español</a> | <a href="README.fr.md">Français</a> | <a href="README.pt-BR.md">Português (Brasil)</a> | <a href="README.ru.md">Русский</a> | <a href="README.ar.md">العربية</a> | <a href="README.bn.md">বাংলা</a> | <a href="README.fa.md">فارسی</a> | <a href="README.tr.md">Türkçe</a>
</p>

> Bağımsız, yerel öncelikli MIT istemcisi — kendi hesabınızı veya API anahtarınızı getirin. OpenCode, Anthropic, Google veya OpenAI ile bağlantılı değildir. Hiçbir AndCode arka ucu istemlerinizi veya token'larınızı aktarmaz. [Yasal ve Üçüncü Taraf Yazılımlar](#yasal-ve-üçüncü-taraf-yazılımlar) bölümüne bakın.

<div align="center">

### Ekran Görüntüleri

<table>
  <tr>
    <td align="center"><img src="screenshots/navigation-drawer.jpg" width="180" alt="Ajanlar, projeler ve son sohbetlerle gezinme çekmecesi"><br><em>Gezinme çekmecesi</em></td>
    <td align="center"><img src="screenshots/model-picker.jpg" width="180" alt="Aranabilir favori modellerle model ve çalışma zamanı seçici"><br><em>Model ve çalışma zamanı seçici</em></td>
    <td align="center"><img src="screenshots/repository-chat.jpg" width="180" alt="AndCode deposunu inceleyen bir ajanla sohbet"><br><em>Depo sohbeti</em></td>
  </tr>
  <tr>
    <td align="center"><img src="screenshots/image-generation.jpg" width="180" alt="Konuşma içinde gösterilen ajan tarafından üretilmiş görsel"><br><em>Görsel üretimi</em></td>
    <td align="center"><img src="screenshots/schedules.jpg" width="180" alt="Günlük çalıştırması etkin zamanlanmış istem"><br><em>Zamanlanmış görevler</em></td>
    <td align="center"><img src="screenshots/run-result.jpg" width="180" alt="Sohbeti açma seçeneğiyle tamamlanmış zamanlanmış çalıştırma"><br><em>Çalıştırma sonucu</em></td>
  </tr>
</table>

</div>

---

## İçindekiler

- [Neden AndCode?](#neden-andcode)
- [Desteklenen Ajanlar](#desteklenen-ajanlar)
- [Özellikler](#özellikler)
- [Antigravity](#antigravity)
- [Codex](#codex)
- [Uzak OpenCode](#uzak-opencode)
- [Ekranlar](#ekranlar)
- [Hızlı Başlangıç](#hızlı-başlangıç)
- [Güvenlik](#güvenlik)
- [Cihaz Üstü Çalışma Zamanı Ayrıntıları](#cihaz-üstü-çalışma-zamanı-ayrıntıları)
- [Devir (Sohbet Ortasında Çalışma Zamanı Değiştirme)](#devir-sohbet-ortasında-çalışma-zamanı-değiştirme)
- [OpenCode Desktop'a Bağlanma](#opencode-desktopa-bağlanma)
- [Kaynaktan Derleme](#kaynaktan-derleme)
- [Belgeler](#belgeler)
- [Test](#test)
- [Katkıda Bulunma](#katkıda-bulunma)
- [Yasal ve Üçüncü Taraf Yazılımlar](#yasal-ve-üçüncü-taraf-yazılımlar)
- [Lisans](#lisans)

## Neden AndCode?

| Özellik | AndCode | Termux / SSH | Mobil Kod Editörleri (ör. Acode) |
|------------|:-------:|:------------:|:--------------------------------:|
| Dokunmatik öncelikli yerel ajan arayüzü (onaylar, farklar, PR rozetleri) | ✓ | — | — |
| 4 resmi CLI için tek dokunuşla kurulum (OpenCode, Claude Code, Codex, Antigravity) | ✓ | Manuel | Manuel |
| Otomatik yeniden yükleme ve ajan sürümlü tarayıcı içeren satır içi canlı önizleme kartı | ✓ | — | — |
| Telefon ile PC/Mac/Linux arasında sohbet ortasında devir | ✓ | — | — |
| Yerleşik, isteğe bağlı Android cihaz kontrolü MCP'si (`and-code-android`) | ✓ | — | — |
| Cron ile zamanlanmış istemler, ses/uyandırma sözcüğü ve ana ekran widget'ı | ✓ | Manuel | — |

## Desteklenen Ajanlar

| Ajan | Cihaz Üstü | Uzak PC | Durum |
|-------|:---------:|:---------:|--------|
| [OpenCode](https://github.com/sst/opencode) | ✓ | ✓ | Kararlı |
| [Claude Code](https://github.com/anthropics/claude-code) | ✓ | — | Beta |
| [Google Antigravity](https://github.com/google-antigravity/antigravity-cli) | ✓ | — | Beta |
| [OpenAI Codex](https://github.com/openai/codex) | ✓ | — | Beta |

Cihaz üstü ajanlar PRoot aracılığıyla bir Linux ortamında çalışır. OpenCode, Claude Code ve Codex Alpine Linux kullanır; Google Antigravity ayrıca resmi `agy` ikilisi glibc'ye bağlandığı için Alpine yanında bir Debian Bookworm kök dosya sistemi kurar.

## Özellikler

- **Yerel Android arayüzü** — Kodlama ajanları için dokunmatik öncelikli arayüz; günlük kullanımda CLI veya terminal gerekmez
- **Cihaz üstü çalışma zamanı** — Alpine Linux, Git, bash, curl, ripgrep ve kodlama ajanları PRoot aracılığıyla Android cihazınıza otomatik kurulur
- **Depo ve çalışma alanı** — Git depolarını cihazda açın, dosya ağacına göz atın ve dosyaları sözdizimi renklendirmesiyle görüntüleyin
- **Cihaz dosyaları** — Tüm dosyalara erişim verin; tüm telefon (`/sdcard`, SD kartlar, USB sürücüleri) klasör seçicide gezilebilir ve ajana erişilebilir hale gelir; dosyalar uygulamaya kopyalanmak yerine yerinde açılır
- **Git desteği** — Arayüzden durumu görüntüleyin ve farkları inceleyin; diğer Git işlemleri için gömülü çalışma zamanı terminalini kullanın
- **Fark görüntüleyici** — Kod değişikliklerini kabul etmeden önce satır içinde inceleyin
- **Gömülü terminal** — Cihaz üstü çalışma zamanında etkileşimli bir kabuk (gerçek PTY): akışlı çıktı, standart girdi, Ctrl+C, renkler; geldiğiniz çalışma alanında açılır. İçinde başlatılan geliştirme sunucuları (Vite, `python -m http.server`, …) uygulama içi tarayıcıda sayfayı açan çipler olarak görünür. `vim` gibi tam ekran programlar henüz desteklenmiyor
- **Satır içi canlı önizleme** — Bir loopback geliştirme sunucusu veya çalışma alanındaki statik site, konuşma içinde canlı ve etkileşimli bir kart olarak sabitlenebilir (ajanın `browser_preview` aracının isteği veya bir localhost bağlantısıyla). Dosyalar değiştikçe otomatik yenilenir, kayan bir düğmeye küçültülebilir veya iptal edilebilir, tam ekran Konuk Tarayıcıya genişletilebilir. Herkese açık bir sayfa yalnızca ajan kontrolü isteğe bağlı izni verildikten sonra önizlenebilir
- **Ajan sürümlü tarayıcı** — **Ajanın Konuk Tarayıcıyı kontrol etmesine izin ver** seçeneğini açın; ajan aynı tarayıcıyı sizin için kullanabilir: sayfa açabilir veya önizleyebilir, oturum açmanız için size devredebilir (`browser_handoff`) ve `/sdcard` üzerinden fotoğraf ekleyebilir (`browser_upload`). Şifre alanları reddedilir ve kontrol varsayılan olarak kapalıdır
- **Pull request rozetleri** — Sohbette açılan pull request'ler, fark boyutu ve durumuyla (taslak, açık, çakışma, birleştirildi, kapatıldı) giriş alanının üzerinde sabit kalır; GitHub'da açmak için dokunun
- **Araç onayları** — Tehlikeli araç işlemlerini onaylayın veya reddedin
- **Oturum yönetimi** — Oturum oluşturun, sürdürün, yeniden adlandırın ve silin
- **Zamanlanmış görevler** — İstemleri tek seferlik veya yinelenen (cron) zamanlamayla otomatik çalıştırın; çalıştırma geçmişi vardır
- **Ajan tarafından yönetilen ayarlar** — Yerleşik `and-code-settings` MCP sunucusu üzerinden herhangi bir ajandan AndCode ayarlarını (tema, yazı tipleri, model seçimleri, ses, otomatik arşivleme, ...) değiştirmesini veya tüm ajanlara bir MCP sunucusu kaydetmesini isteyin. Güvenliğe duyarlı anahtarlar yalnızca kullanıcıya aittir
- **Android cihaz kontrolü MCP'si (isteğe bağlı)** — Yerleşik `and-code-android` MCP sunucusunu etkinleştirerek ajanların cihaz üzerinde doğrudan UI etkileşimlerini (Erişilebilirlik) otomatikleştirmesine, bildirimleri okumasına veya kablosuz ADB geliştirme/QA döngülerini çalıştırmasına izin verin (varsayılan olarak kapalıdır)
  - **Ajan ekranı (isteğe bağlı, Android 11+)** — **Ajan uygulamalarını arka planda çalıştır** açıkken ajanın açtığı uygulamalar görünmez bir ekranda çalışır; böylece kendi ekranınızı kullanmaya devam edersiniz; bkz. [docs/AGENT_DISPLAY.md](docs/AGENT_DISPLAY.md)
- **Dinamik modeller** — Bağlı ajan örneğinizden canlı olarak alınan modeller, sağlayıcılar ve ajanlar
- **Gerçek zamanlı akış** — SSE tabanlı canlı yanıtlar, araç yürütme ve onay istekleri
- **Yapılandırılmış zaman çizelgesi** — Daraltılabilir akıl yürütme, araç çağrıları ve komut çıktısı
- **Ses + Uyandırma Sözcüğü** — Android konuşma tanıma ile bas-konuş ve uyandırma sözcüğü algılama
- **Metin okuma** — Yanıtları yüksek sesle okuyun
- **Dijital asistan** — Android'in varsayılan asistanı olarak kaydolun (ana hareket / köşeden kaydırma)
- **Ana ekran widget'ı** — Uygulamayı açmadan doğrudan başlatıcıdan bir istem gönderin
- **Güvenli depolama** — Bağlantı kimlik bilgileri Android Keystore ile şifrelenir
- **Yerelleştirilmiş arayüz** — Ayarlar'dan [desteklenen diller](docs/TRANSLATION.md#currently-supported-languages) arasında geçiş yapın

## Antigravity

Google Antigravity (`agy`) aynı PRoot ortamında cihaz üstünde çalışır. Alpine Linux'ta çalışan OpenCode ve Claude Code'un aksine Antigravity, resmi CLI ikilisiyle glibc uyumluluğu için bir Debian Bookworm kök dosya sistemi kullanır.

- **OAuth oturum açma** — Tarayıcı URL'si + tek kullanımlık kod akışıyla kimlik doğrulayın; kimlik bilgileri yalnızca Linux kök dosya sisteminde (`~/.gemini`) saklanır, asla Android tercihlerinde tutulmaz
- **Model seçimi** — Oturum açmış `agy` örneğinden canlı model kataloğu alınır (Gemini, Claude, GPT-OSS varyantları)
- **İzin modları** — Üç kademeli kontrol: Plan, Düzenlemeleri Kabul Et ve Tam Erişim (`--dangerously-skip-permissions`)
- **MCP sunucuları** — Resmi CLI'nin yapılandırma biçimiyle eşleşecek şekilde `~/.gemini/config/mcp_config.json` dosyasını doğrudan okuyup yazın
- **Korumalı alan başlatıcısı** — Açık terminal ölçüleriyle PTY tabanlı süreç; `AGY_CLI_DISABLE_AUTO_UPDATE=1` güncellemeleri uygulama kontrolünde tutar

## Codex

OpenAI'nin Codex CLI'si OpenCode ve Claude Code ile aynı Alpine/PRoot korumalı alanında cihaz üstünde çalışır ve `app-server` JSON-RPC protokolü üzerinden uygulamayla konuşur.

- **Oturum açma** — Diğer sağlayıcılarla aynı oturum açma iletişim kutusu üzerinden ChatGPT hesabı (tarayıcı akışı) veya OpenAI API anahtarı
- **MCP sunucuları** — Resmi `codex mcp` alt komutuyla yönetilir; uygulama `~/.codex/config.toml` dosyasını asla elle düzenlemez
- **Görsel üretimi** — Yerleşik `image_gen` aracından gelen görseller sohbette satır içinde gösterilir
- **Kurulum** — Kurulum kılavuzundan veya Ayarlar → Ajanlar → Codex üzerinden kurulabilir; Codex'in musl bağlantılı ikilisi paylaşılan Alpine ortamında doğrudan çalıştığı için ayrı bir kök dosya sistemi gerekmez

Uygulama ayrıntıları için [docs/CODEX.md](docs/CODEX.md) bölümüne bakın.

## Uzak OpenCode

Cihaz üstü ajanlara ek olarak AndCode, PC/Mac/Linux üzerinde çalışan OpenCode'a da ek bir özellik olarak bağlanabilir:

- **Uzak bağlantı** — LAN veya Tailscale üzerinden bağlanın
- **Çalışma zamanı değiştirme** — Sohbet ortasında bile yerel ve uzak çalıştırma arasında sorunsuz geçiş yapın (devir)
- **Keşif** — QR kodu veya mDNS ile PC'leri bulun (yapılandırmasız LAN keşfi)

## Ekranlar

| Ekran | Açıklama |
|--------|-------------|
| Sohbet | Ana ekran ve konuşma görünümü — son oturumlar, daraltılabilir akıl yürütme/araçlar, sesli giriş, model değiştirme, onaylar, devir |
| Çalışma alanları | Yerel çalışma zamanı kurulumu, PC bağlantıları, çalışma klasörleri, dosya tarayıcısı, kod görüntüleyici, gömülü terminal |
| Zamanlanmış görevler | Tek seferlik veya yinelenen (cron) istemleri oluşturun, düzenleyin, etkinleştirin/devre dışı bırakın ve çalıştırma geçmişini inceleyin |
| Ayarlar | Ajanlar ve sağlayıcılar, GitHub, MCP sunucuları, model görünürlüğü, ses/TTS, dijital asistan, dil |

## Hızlı Başlangıç

### Seçenek A: Cihaz Üstü (PC gerekmez)

1. [Releases](https://github.com/yuga-hashimoto/and-code/releases/latest) sayfasından APK'yı yükleyin
2. Uygulamayı açın → **Çalışma alanları** → **Bu Android cihaz** → **Bu cihazda kur** seçeneğine dokunun
3. Çalışma zamanının indirilip kurulmasını bekleyin (iyi bir bağlantıda yaklaşık 2 dk)
4. Kodlama ajanınızı seçin ve sohbete başlayın

### Seçenek B: Uzak PC

1. PC'nizde OpenCode'u başlatın:

```bash
OPENCODE_SERVER_PASSWORD='your-strong-password' \
  opencode serve --hostname 0.0.0.0 --port 4096 --mdns
```

2. APK'yı Android cihazınıza yükleyin
3. Uygulamayı açın → **Çalışma alanları** → **Bağlantı ekle**
4. PC'nizin IP'sini girin (veya otomatik keşif için **LAN araması** / **QR kodu** kullanın)

```text
Name:     Mac mini
URL:      http://192.168.1.10:4096
Username: opencode
Password: your-strong-password
```

> Tailscale de çalışır: `http://100.x.y.z:4096` veya `http://your-mac.tailnet-name.ts.net:4096`

### QR Kodu Kurulumu

PC'nizde bir QR kodu oluşturun:

```bash
npx qrcode "opencode://connect?name=Mac%20mini&url=http%3A%2F%2F192.168.1.10%3A4096&username=opencode&password=your-password&insecure=true"
```

Ardından uygulamada **Çalışma alanları** → **QR ile ekle** üzerinden tarayın.

## Güvenlik

- 4096 numaralı bağlantı noktasını **asla** doğrudan internete açmayın
- Bağlantı için LAN veya Tailscale kullanın
- Genel ağlarda HTTPS ters vekil sunucusu kullanın
- Uygulama tehlikeli işlemleri asla otomatik onaylamaz
- LAN üzerinde düz metin HTTP, bağlantı başına açık onay gerektirir
- PRoot bir uyumluluk çalışma zamanıdır, tam güvenlikli bir korumalı alan değildir. Tam erişim / izin atlama modları, resmi CLI'nin size sormadan komut çalıştırmasına ve dosyaları düzenlemesine izin verir; uygulama bunu açmadan önce uyarır, ancak yine de önemli dosyaları yedeklemeli ve bir ajanı yalnızca güvendiğiniz depolar, istemler ve MCP sunucularına yönlendirmelisiniz
- `opencode://connect` akışı için oluşturulan QR kodları düz metin bir bağlantı şifresi içerebilir — yalnızca güvendiğiniz bir kaynaktan gelen kodları tarayın ve yazdırılan/gösterilen bir QR kodunu o şifreyi paylaşmakla aynı şekilde değerlendirin

## Cihaz Üstü Çalışma Zamanı Ayrıntıları

Kurulum süreci (Çalışma alanlarından başlatılır):

1. APK'ya gömülü yerel PRoot çalıştırıcısını doğrular
2. Alpine Linux minirootfs'i resmi CDN'den indirir
3. Ajan ikilisini GitHub Releases'ten indirir
4. Her ikisi için SHA-256 sağlama toplamlarını doğrular
5. Özel bir uygulama dizinine çıkarır
6. Alpine içine Git, bash, curl, ripgrep ve CA sertifikalarını kurar
7. Ajan sunucusunu `127.0.0.1:4097` adresinde başlatır
8. Uygulamayı yerel çalışma zamanına geçirir

Sabitlenmiş sürümler (ajan değişiklikleri olmadan uygulama sürümleriyle güncellenebilir; bkz. [`local-runtime-manifest.json`](app/src/main/assets/local-runtime-manifest.json)):

- Alpine Linux 3.24.1
- OpenCode 1.19.6
- Google Antigravity CLI 1.5.27 (Debian Bookworm kök dosya sistemi)
- Mimariler: arm64-v8a, x86_64

## Devir (Sohbet Ortasında Çalışma Zamanı Değiştirme)

Bir sohbette model ve çalışma zamanı seçicisini açıp başka bir ajan seçin — ekran aynı konuşmada kalır ve sonraki mesaj konuşma bağlamını yeni ajana taşır. Aynı geçiş, oran sınırı, bölge kilidi ve kimlik doğrulama hata kartlarından da sunulur; böylece bir sohbet her şeyi yeniden yazmadan başka bir sağlayıcıda veya cihazda devam edebilir (ör. yolda cihaz üstünde başlayıp evde PC'nizde sürdürmek). Taşınan konuşma geçmişi, yeni oturum çekmeceden yeniden açıldığında da korunur.

## OpenCode Desktop'a Bağlanma

`~/.config/opencode/opencode.json` dosyasına sunucu yapılandırmasını ekleyin:

```json
{
  "server": {
    "port": 4096,
    "hostname": "0.0.0.0",
    "mdns": true
  }
}
```

Masaüstü uygulamasını yeniden başlatın, ardından Android uygulamasından **LAN araması** ile bulun.

## Kaynaktan Derleme

Gereksinimler: JDK 17, Android SDK, Python 3, ağ erişimi (yalnızca ilk derleme)

```bash
./gradlew detekt spotlessCheck :app:lintGithubDebug :app:testGithubDebugUnitTest :app:assembleGithubDebug :app:assembleGithubRelease
```

Çıktı APK'ları:

```text
app/build/outputs/apk/github/debug/app-github-debug.apk
app/build/outputs/apk/github/release/app-github-release-unsigned.apk
```

Cihaza kurulum:

```bash
adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk
```

## Belgeler

- [Cihaz Üstü Çalışma Zamanı Tasarımı](docs/LOCAL_RUNTIME.md)
- [Antigravity Yerel Çalışma Zamanı](docs/ANTIGRAVITY.md)
- [Antigravity Ajan Eşdeğerliği Tasarımı](docs/superpowers/specs/2026-07-27-antigravity-agent-parity-design.md)
- [Codex Yerel Çalışma Zamanı](docs/CODEX.md)
- [CI Kılavuzu](docs/CI.md)
- [Sürüm Kılavuzu](docs/RELEASE.md)
- [Çeviri Kılavuzu](docs/TRANSLATION.md)
- [Cihaz Doğrulama Matrisi](docs/device-matrix.md)

## Test

Bu proje BrowserStack ile test edilmiştir.

Güvenlik taraması [Snyk](https://snyk.io/) tarafından sağlanmaktadır.

## Katkıda Bulunma

Katkılar memnuniyetle karşılanır — kod, hata bildirimleri, cihaz uyumluluk raporları ve çeviriler! İş akışlarını paylaşmak veya soru sormak için [GitHub Discussions](https://github.com/yuga-hashimoto/and-code/discussions) topluluğuna katılın, kurulum ve iş akışı için [CONTRIBUTING.md](CONTRIBUTING.md) dosyasına, uygulamayı çevirmeye yardım etmek isterseniz [docs/TRANSLATION.md](docs/TRANSLATION.md) dosyasına bakın.

## Yasal ve Üçüncü Taraf Yazılımlar

- **Bağlantılı değildir.** AndCode bağımsız bir projedir. OpenCode, Anthropic, Google veya OpenAI ile bağlantılı değildir; onlar tarafından onaylanmamış, fonlanmamış veya resmi olarak desteklenmemektedir.
- **Resmi CLI'lar cihaz üstünde çalışır.** OpenCode, Claude Code, Google Antigravity ve OpenAI Codex, ilgili projelerinin resmi, değiştirilmemiş ikilileridir; resmi dağıtım kanallarından indirilir ve cihazınızdaki PRoot Linux ortamında (veya OpenCode için kendi PC/Mac/Linux makinenizde) çalıştırılır. AndCode onların ajan mantığını çatallamaz, yamalamaz veya yeniden uygulamaz.
- **Kendi hesabınızı veya API erişiminizi kendiniz getirirsiniz.** AndCode Claude, Antigravity, Codex, OpenCode-model veya GitHub erişimi satmaz, yeniden satmaz veya başka şekilde sağlamaz. Kendi hesabınız veya sağlayıcı yapılandırmanızla kimlik doğrularsınız; bu, ilgili sağlayıcının güncel hizmet şartlarına tabidir.
- **AndCode istemleri veya token'ları kendi sunucuları üzerinden aktarmaz.** İstemlerin, dosyaların veya OAuth token'larının geçtiği bir AndCode arka ucu yoktur. İstekler doğrudan cihaz üstü CLI'den (veya PC'nizdeki OpenCode sunucusundan) yapılandırdığınız sağlayıcıya gider. Bkz. [docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md).
- **OAuth token'ları araçlar arasında yeniden kullanılmaz.** Claude Code, Antigravity ve Codex, OAuth kimlik bilgilerini resmi CLI'lerinin normalde yapacağı gibi Linux/Debian kök dosya sistemi içinde tutar; AndCode bunları asla Android uygulama ayarlarına, başka bir ajanın kimlik bilgisi deposuna veya harici bir hizmete kopyalamaz.
- **Ayrıca bkz.:** [PRIVACY.md](PRIVACY.md), [TERMS.md](TERMS.md), [THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md), [TRADEMARKS.md](TRADEMARKS.md) ve [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) (gömülü çalışma zamanı bileşenleri ve bağımlılıklar için OSS lisansları). Bunların tümüne uygulamada **Ayarlar → Yasal ve Gizlilik** üzerinden çevrimdışı da erişilebilir.

Çalışma zamanı oluşturma, kodlama ajanları için yeniden tasarlanmış genel Termux paket çözümleme/çıkarma mantığını yeniden kullanır; MIT lisanslı Hermes Agent Android uygulamasından esinlenilmiştir. Gömülü üçüncü taraf bileşenlerin tam listesi ve lisansları için [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) dosyasına bakın.

## Lisans

Bu depodaki **AndCode kaynak kodu** [MIT lisanslıdır](LICENSE). Bu lisans yalnızca AndCode'un kendi Kotlin/Android kodunu kapsar — AndCode'un kurduğu veya başlattığı üçüncü taraf CLI'ları, çalışma zamanlarını veya paketleri (Claude Code, Google Antigravity, OpenAI Codex, OpenCode, PRoot, Alpine/Debian paketleri ve diğerleri) kapsamaz; bunların her biri kendi upstream lisansı altında dağıtılır. Bkz. [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) ve [TRADEMARKS.md](TRADEMARKS.md).
