PadBridge — USB gamepad -> Bluetooth HID gamepad

1) Android Studio ile bu klasörü aç (File > Open), Gradle sync bitsin.
2) Build > Build APK(s)  ->  app/build/outputs/apk/debug/app-debug.apk
3) Telefona yükle, uygulamayı aç, Bluetooth izinlerini ver.
4) Gamepadi OTG/USB kablosu ile telefona tak; ekranda "USB kablo ✓" görünmeli.
5) Hedef cihazın Bluetooth ayarlarından "Pad Köprüsü"nü eşleştir
   (gerekirse "Telefonu görünür yap" butonuna bas). Sonra bağlan.
6) Uygulama ön plandayken gamepad girişleri hedefe gönderilir.
