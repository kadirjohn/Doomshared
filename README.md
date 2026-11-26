# Doomshared

Android'de ekran görüntüsü veya ekran kaydı paylaşıldıktan sonra cihazdaki kaynak dosyayı temizleyen *kişisel uygulama*.

**Mimari:** Tek APK içinde 3 izole çalışma modu — Shizuku (rootsuz ADB), Sadece Root, Vector/LSPosed (libxposed API 101)
**Uyumluluk:** Android 12 – Android 17 (API 31–37) · Doğrulanan cihazlar: Xiaomi 15 Ultra (Neoteric OS / Android 17) + Pixel 9
**Durum:** v0.6.0 — 3 modlu katı izolasyon (LSPosed / Root / Shizuku); Android 12+ desteği; Material 3 Expressive ayarlar & kayıt yöneticisi; optik dengeli squircle morph balonu

## Ne yapıyor

Sistemin **normal** paylaşım akışına dokunmadan eklenir (gözlemci mimari —
uygulama asla ikinci bir paylaşım menüsü açmaz):

1. **Modül** (SystemUI + IntentResolver'a enjekte) yalnızca yakalar: sistem
   paylaşım menüsü (chooser) açıldığında oturumu etiketler; kullanıcı hedefi
   seçtiğinde ve hedef başlamak üzereyken, kaynak MediaStore URI'sini
   uygulamaya güvenli broadcast ile bildirir.
2. **Uygulama** kaynağın geçici kopyasını hazırlar (alıcı dosyayı geç açarsa
   paylaşım bozulmasın diye) ve balonu gösterir.
3. **Hedef açılınca:**
   - **Manuel mod (varsayılan):** kenarda basılı tutma balonu çıkar. ~0,5 sn
     basılı tutmak kaynak dosyayı kalıcı siler. Kısa dokunuş, erken bırakma,
     kapatma, zaman aşımı → dosya korunur.
   - **Otomatik mod (kapalı başlar):** hedef açılışı + hazır kopya koşulunda
     onaysız silme. Ekran görüntüsü ve ekran kaydı ayrı ayrı ayarlanır.
4. **Silme doğrulanır:** MediaStore sahipliği izin vermiyorsa sistem silme
   onayıyla, izin veriyorsa doğrudan silinir; kayıt + dosya gerçekten yoksa
   başarı bildirilir. Her başarısızlıkta kaynak korunur.

### Balon davranışı (v3 tasarım)

- **Kenara yapışık yarı-hap:** düz kenar ekrana bitişik, iç uç yarım-çember.
- **Ortaya sürüklenince:** tek pill genişliği yolculukta **sürekli** daireye
  morphlanır (ayrık şekil geçişi yok — glitch'siz). Geri getirince aynı
  eğriyle smooth yeniden yapışır (220ms).
- Fizik: serbest bırakınca atalet + kenarlardan sekme; konum hatırlanır
  (kenara yapışık veya serbest nokta).
- Basılı tutma: ani kırmızı değil, ilerleyici ısınma (500ms); bırakınca
  yumuşak söndürme, kaynak korunur. Onay sonrası ~95ms'de çıkış animasyonu:
  serbest daire yerinde sönümlenir, yapışık hap kenara kayar.
- **Boyut ayarları:** Ayarlar → Görünüm boyutu. Balon ve ikon ayrı %60-160
  ölçeklenir (dp bazlı otomatik varsayılan %100); slider sürüklerken ekranda
  **canlı önizleme balonu** belirir (silme yapmaz, otomatik gizlenir).
- **SystemUI yeniden başlat:** ayarların üstündeki düğüm root ile SystemUI'yi
  restart eder (modül taze yüklenir); root yoksa açık hata metni.

## Güvenlik sözleşmesi

- Yalnızca modülün bildirdiği **tekil MediaStore URI'si** işleme girer —
  ad/zaman tahmini yok.
- Hedef açılış bildirimi kimlik doğrulamalıdır (`sentFromPackage` =
  `com.android.intentresolver`) ve atomik tek-sefer kabul edilir.
- Oturum durum makinesi terminal aşamalardan geri dönemez: doğrulanmış silme
  sonrası yeniden canlanma yok.
- Vazgeçilen paylaşımlarda (menü hedefsiz kapandı) silme yok: gözlemci hedef
  başlatması görmez.
- Alıcı uygulama içindeki gönderim durumu doğrulanamaz (uygulamaya özel);
  sözleşme **hedefin açılmasıdır**. Manuel moddaki silme tuşu bu sözleşmeyi
  taşır; otomatik mod açılırken onay penceresinde açıkça belirtilir.

## Kurulum (kişisel cihaz)

Gereksinimler: KernelSU/Magisk root + Vector (v2.2+, API 101+).

```sh
./scripts/install-module.sh --restart-systemui
```

Script derler, kurar, modülü etkinleştirir, scope ayarlar
(`com.android.systemui`, `com.android.intentresolver`) ve SystemUI'yi
restart eder. Alternatif elle:

```sh
adb install -r app-release.apk
su 0 /data/adb/modules/zygisk_vector/cli modules enable dev.kc4ca.doomshared
su 0 /data/adb/modules/zygisk_vector/cli scope add dev.kc4ca.doomshared com.android.systemui/0 com.android.intentresolver/0
su 0 killall com.android.systemui   # modül enjeksiyonu
```

## Geliştirme

```sh
gradle :app:testDebugUnitTest    # birim testleri (57 test)
./scripts/install-module.sh      # derle + kur + etkinleştir
```

Kapsamlı plan ve test senaryoları: `info/` (gitignore'da — kişisel arşiv).

## Sınırlar (v0.1)

- Galeri/Dosyalar'dan başlayan paylaşımlar kapsam dışı (GAL-01/02 → v2).
- Stok HyperOS ve diğer ROM davranışı doğrulanmadı (ROM-01/02 → v2).
- Hedef uygulama içindeki gerçek gönderim teslimi doğrulanamaz.
