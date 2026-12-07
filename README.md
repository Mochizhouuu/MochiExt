# Anichin — Ekstensi CloudStream 3

Ekstensi CloudStream 3 (MainAPI) untuk [anichin.moe](https://anichin.moe/) — fansub donghua Sub Indo.

## Fitur
- Katalog: Donghua terbaru, populer, teratas, ongoing, tamat (dengan pagination)
- Search
- Info seri lengkap: poster, sinopsis, genre, studio, status, tahun
- Episode lengkap (termasuk movie / PV / special)
- Multi-server (mirror) per episode:
  - **Rumble** (kualitas 1080p–240p via API, fallback playlist hls-vod)
  - **Dailymotion** (via mirror nunadrama, 720p/480p)
  - **Ok.ru**
  - **VidHide-family** (morencius / vidhide / minochinos / bingezove / vidara — decode JS packed)
  - Fallback ke extractor bawaan CloudStream untuk mirror lainnya
- Unduhan: mendukung M3U8 (download support aktif)

## Instalasi

### Opsi 1 — In-app compiler (paling mudah)
1. Buka CloudStream 3 → **Ekstensi** → **Tambah Ekstensi** → **Compile**
2. Paste seluruh isi [`Anichin/src/main/kotlin/dev/agnes/AnichinMoe.kt`](Anichin/src/main/kotlin/dev/agnes/AnichinMoe.kt)
3. Nama class: `AnichinMoe`
4. Kompilasi, selesai.

### Opsi 2 — Repo ekstensi (butuh file `.cs3` di branch `builds`)
1. Build dulu:
   ```bash
   ./gradlew make makePluginsJson
   ```
2. Commit hasil `source/Anichin/build/Anichin.cs3` + `plugins.json` ke branch `builds` (CI sudah otomatis melakukan ini saat push ke `main`).
3. Di CloudStream 3: **Ekstensi** → **Repo Ekstensi** → tambah
   `https://raw.githubusercontent.com/Mochizhouuu/MochiExt/main/repo.json`

### Opsi 3 — Build APK
```bash
./gradlew :Anichin:assemble
```

## Catatan
- Sumber situs adalah fansub; gunakan dengan bijak.
- Mirror Rumble/Dailymotion bisa berubah sewaktu-waktu; kalau satu server mati, biasanya mirror lain tetap jalan.

## Kredit
- Struktur ekstraksi mirror (base64 option, Rumble embedJS, VidHide packed-JS) merujuk pola umum ekstensi CloudStream komunitas.
