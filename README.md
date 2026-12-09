# SingTun (Windows & Android)

`sing-box` çekirdeği üzerine kurulu, Windows masaüstü ve Android mobil istemcilerini içeren kişisel proxy/VPN projesi.

## Depo Yapısı
- `windows/` — Python + PyInstaller tabanlı Windows masaüstü istemcisi kaynak kodları.
- `android/` — Kotlin + Jetpack Compose + `libbox.aar` tabanlı Android uygulaması kaynak kodları.

---

## Hızlı Kurulum

Uygulamaları hemen kullanmak için bu deponun sağ sütunundaki **Releases** bölümünden en güncel sürümü indir:

### Windows
1. `SingTun-v2.0-win-x64.zip` dosyasını bir klasöre çıkar.
2. İlk açılışta `Kur-Baslat.bat` dosyasını çalıştır (dosya güvenlik kilidini kaldırır, WebView2 / VC++ Redistributable / .NET 4.8+ önkoşullarını denetler, isteğe bağlı masaüstü kısayolu oluşturur ve `SingTun.exe` uygulamasını başlatır).
3. İlk açılışta abonelik veya VLESS bağlantını ekle.

### Android
1. `SingTun-v2.0-android.apk` dosyasını telefona indirip kur (APK imzalıdır, ekstra anahtar gerekmez).
2. İlk açılışta abonelik veya VLESS bağlantını ekle.

> **Gizlilik Notu:** Kişisel VDS profilleri (`profiles.json`, `settings.json`), Android imza anahtarı (`*.jks`) ve yerel ortam dosyaları (`local.properties`) güvenlik nedeniyle bu depoda ve release paketlerinde tutulmaz.
