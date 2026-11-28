# Wi-Fi Direct Tether (HP A Root Aman + Bypass LAN VPN)

Aplikasi Android ringan untuk berbagi internet dari **HP A** ke **HP B** melalui **Wi-Fi Direct + HTTP/HTTPS Proxy** tanpa putus saat **VPN Play Store** aktif di HP A.

## Kenapa Aman untuk HP A yang Rooted?
Berbeda dengan tutorial root yang mengubah `iptables` atau DNS secara global, aplikasi ini:
- **Tidak** menyentuh `iptables`, DNS, atau file sistem permanen.
- Hanya menyisipkan 2 aturan `ip rule` di RAM khusus untuk subnet lokal Wi-Fi Direct (`192.168.49.0/24`):
  - `ip rule add pref 100 to 192.168.49.0/24 lookup main`
  - `ip rule add pref 101 from 192.168.49.0/24 lookup main`
- Otomatis menghapus kedua aturan tersebut saat tombol **Hentikan** ditekan (dan juga hilang otomatis jika HP restart).
- Tersedia tombol **Reset / Bersihkan Rute Root** di layar utama.

## Cara Build APK
1. Buka folder proyek `wifi-direct-tether` ini di **Android Studio**.
2. Tunggu Gradle sync selesai, lalu pilih **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
3. Install APK ke **HP A**.

## Cara Pemakaian
### Di HP A (Penyedia)
1. Nyalakan **Wi-Fi** dan **Lokasi (GPS)** (syarat sistem Android untuk Wi-Fi Direct).
2. Nyalakan **VPN Play Store** seperti biasa.
3. Buka **Wi-Fi Direct Tether**, pastikan switch **Izinkan LAN saat VPN aktif** menyala, lalu tekan **Mulai** dan izinkan akses Root (`su`).
4. Catat **SSID** dan **Password** yang muncul di layar.

### Di HP B (Penerima — Tidak Perlu Install Aplikasi)
1. Buka **Pengaturan Wi-Fi** di HP B.
2. Sambungkan ke **SSID** yang tampil di HP A menggunakan **Password** tersebut.
3. Buka detail jaringan Wi-Fi tersebut > ubah **Proxy** menjadi **Manual**:
   - **Proxy host name:** `192.168.49.1`
   - **Proxy port:** `8080`
4. Simpan dan HP B siap terhubung ke internet.
