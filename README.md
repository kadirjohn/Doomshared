# Doomshared

Android'de ekran görüntüsü veya ekran kaydı paylaşıldıktan sonra cihazdaki kaynak dosyayı temizleyen kişi*uş uygulaması*.

**Mimari:** Kotlin uygulaması + Vector/LSPosed modülü (libxposed API 101)
**Hedef cihaz:** Xiaomi 15 Ultra — Neoteric OS / Android 17 (API 37)
**Durum:** v0.1.0 — ilk yüklenebilir prototip

## Ne yapıyor

Sistemin normal paylaşım akışına eklenir:

1. **Modül** (Vector ile SystemUI'ye enjekte) yalnızca yakalar: kullanıcı ekran görüntüsü önizlemesinden veya ekran kaydı bildiriminden **Paylaş**'a bastığında, kaynak MediaStore URI'sini uygulamaya bildirir.
2. **Uygulama** kaynağın uygulamaya özel geçici bir kopyasını hazırlar (alıcı dosyayı geç açarsa paylaşım bozulmasın diye), kendi sistem paylaşım menüsünü açar ve **resmi chooser callback'ini** bekler.
3. **Hedef açılınca:**
   - **Manuel mod (varsayılan):** kenarda basılı tutma balonu çıkar. ~0,5 sn basılı tutmak kaynak dosyayı kalıcı siler. Vazgeç, kapatma, zaman aşımı → dosya korunur.
   - **Otomatik mod (kapalı başlar):** hedef açılışı + hazır kopya koşulunda onaysız silme. Ekran görüntüsü ve ekran kaydı ayrı ayarlanır.
4. **Silme doğrulanır:** hem MediaStore kaydı hem dosya gerçekten yoksa başarı bildirilir. Her başarısızlıkta kaynak korunur.

## Güvenlik sözleşmesi

- Yalnızca modülün bildirdiği **tekil MediaStore URI'si** işleme girer — ad/zaman tahmini yok.
- Oturum durum makinesi terminal aşamalardan geri dönemez: doğrulanmış silme sonrası yeniden canlanma yok.
- Vazgeçilen paylaşımlarda (menü hedefsiz kapandı) silme yok: callback hiç gelmez.
- Alıcı uygulama içindeki gönderim durumu doğrulanamaz (uygulamaya özel); sözleşme **hedefin açılmasıdır** — ayarlar ekranında açıkça belirtilir.

## Kurulum (kişisel cihaz)

Gereksinimler: KernelSU/Magisk root + Vector (v2.2+, API 101+) veya LSPosed.

```sh
adb install -r app-release.apk
# Vector CLI ile (veya manager UI):
su 0 /data/adb/modules/zygisk_vector/cli modules enable dev.kc4ca.doomshared
su 0 /data/adb/modules/zygisk_vector/cli scope add dev.kc4ca.doomshared com.android.systemui/0 com.android.intentresolver/0
# SystemUI'ye enjekte olması için bir kez SystemUI restart (veya reboot)
```

## Geliştirme

```sh
./gradlew :app:testDebugUnitTest   # birim testleri (43 test)
./gradlew :app:assembleRelease     # ~1.4 MB APK
```

Kapsamlı plan ve test senaryoları: `info/` (gitignore'da — kişisel arşiv).

## Sınırlar (v0.1)

- Galeri/Dosyalar'dan başlayan paylaşımlar kapsam dışı (yalnızca SystemUI yakalama akışları).
- Stok HyperOS davranışı doğrulanmadı ("doğrulanmadı").
- Hedef uygulama içindeki gerçek gönderim teslimi doğrulanamaz.
